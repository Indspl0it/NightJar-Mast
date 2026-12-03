"""Tests for egress_counters.py. Standard library only, no device and no adb.

Run: python3 -m unittest discover -s quality/host/privacy-l2
"""
from __future__ import annotations

import io
import json
import tempfile
import unittest
from pathlib import Path

import egress_counters as ec

UID = 10234
HOSTS = {"regions.nightjar-mast.invalid"}


def table(rows: str, chain: str = "nj_egress") -> str:
    return (
        "Chain OUTPUT (policy ACCEPT 0 packets, 0 bytes)\n"
        "    pkts      bytes target     prot opt in     out     source               destination\n"
        f"     900    90000 {chain}  all  --  *      *       0.0.0.0/0            0.0.0.0/0\n"
        "\n"
        f"Chain {chain} (1 references)\n"
        "    pkts      bytes target     prot opt in     out     source               destination\n"
        + rows
    )


def allow(pkts: int, host: str = "regions.nightjar-mast.invalid", uid: str = str(UID)) -> str:
    return (f"{pkts:8d} {pkts * 100:10d} ACCEPT     tcp  --  *      *       0.0.0.0/0            "
            f"192.0.2.10           owner UID match {uid} /* nj-allow:{host} */\n")


def drop(pkts: int, uid: str = str(UID)) -> str:
    return (f"{pkts:8d} {pkts * 60:10d} DROP       all  --  *      *       0.0.0.0/0            "
            f"0.0.0.0/0            owner UID match {uid}\n")


def bare_accept(pkts: int) -> str:
    return (f"{pkts:8d} {pkts * 60:10d} ACCEPT     udp  --  *      *       0.0.0.0/0            "
            f"198.51.100.7         owner UID match {UID}\n")


class ParseTest(unittest.TestCase):
    def test_parses_owner_rules_comments_and_positions(self) -> None:
        rules = ec.parse_table("ipv4", table(allow(5) + drop(2)))
        owner = [r for r in rules if r.uid_range]
        self.assertEqual(len(owner), 2)
        self.assertEqual(owner[0].chain, "nj_egress")
        self.assertEqual(owner[0].index, 1)
        self.assertEqual(owner[0].target, "ACCEPT")
        self.assertEqual(owner[0].destination, "192.0.2.10")
        self.assertEqual(owner[0].allow_host, "regions.nightjar-mast.invalid")
        self.assertEqual(owner[1].target, "DROP")
        self.assertIsNone(owner[1].allow_host)

    def test_uid_range_and_rule_without_target(self) -> None:
        text = table("      3      300            all  --  *      *       ::/0                 ::/0                 owner UID match 10000-19999\n")
        rule = [r for r in ec.parse_table("ipv6", text) if r.uid_range][0]
        self.assertEqual(rule.target, "")
        self.assertTrue(rule.matches_uid(UID))
        self.assertFalse(rule.matches_uid(9999))

    def test_reversed_range_matches_nothing(self) -> None:
        text = table("      3      300 ACCEPT     all  --  *      *       0.0.0.0/0  0.0.0.0/0  owner UID match 20000-10000\n")
        rule = [r for r in ec.parse_table("ipv4", text) if r.chain == "nj_egress"][0]
        self.assertIsNone(rule.uid_range)

    def test_skips_lines_that_do_not_parse(self) -> None:
        rules = ec.parse_table("ipv4", "garbage\nChain X (policy DROP)\n pkts bytes\n x y z\n")
        self.assertEqual(rules, [])

    def test_too_large_listing_is_an_error(self) -> None:
        with self.assertRaises(ec.CheckError):
            ec.parse_table("ipv4", "x" * (ec.MAX_TABLE_CHARS + 1))


class JudgeTest(unittest.TestCase):
    def rules(self, rows: str) -> list[ec.Rule]:
        return ec.parse_table("ipv4", table(rows))

    def test_only_allow_listed_hosts_counted_passes(self) -> None:
        verdict = ec.judge(self.rules(allow(5) + drop(0)), self.rules(allow(25) + drop(0)), UID, HOSTS)
        self.assertEqual(ec.decide(verdict), ec.PASS)
        self.assertEqual(verdict.allowed[0][1], 20)

    def test_blocked_traffic_is_reported_but_passes(self) -> None:
        verdict = ec.judge(self.rules(allow(5) + drop(1)), self.rules(allow(5) + drop(4)), UID, HOSTS)
        self.assertEqual(ec.decide(verdict), ec.PASS)
        self.assertEqual(verdict.blocked[0][1], 3)

    def test_accept_without_host_is_a_finding(self) -> None:
        verdict = ec.judge(self.rules(bare_accept(0)), self.rules(bare_accept(2)), UID, HOSTS)
        self.assertEqual(ec.decide(verdict), ec.FINDING)
        self.assertIn("no nj-allow host", verdict.findings[0][2])

    def test_host_not_in_allow_list_is_a_finding(self) -> None:
        before = self.rules(allow(0, host="evil.example"))
        after = self.rules(allow(1, host="evil.example"))
        verdict = ec.judge(before, after, UID, HOSTS)
        self.assertEqual(ec.decide(verdict), ec.FINDING)
        self.assertIn("evil.example", verdict.findings[0][2])

    def test_other_uid_is_ignored(self) -> None:
        verdict = ec.judge(None, self.rules(bare_accept(9).replace(str(UID), "10999")), UID, HOSTS)
        self.assertEqual(verdict.owner_rules, 0)
        self.assertEqual(ec.decide(verdict), ec.UNDECIDED)

    def test_no_owner_rule_is_undecided(self) -> None:
        verdict = ec.judge(None, self.rules(""), UID, HOSTS)
        self.assertEqual(ec.decide(verdict), ec.UNDECIDED)

    def test_counter_that_went_down_is_an_error(self) -> None:
        with self.assertRaises(ec.CheckError):
            ec.judge(self.rules(allow(9)), self.rules(allow(2)), UID, HOSTS)

    def test_rule_that_changed_is_an_error(self) -> None:
        with self.assertRaises(ec.CheckError):
            ec.judge(self.rules(allow(1)), self.rules(bare_accept(1)), UID, HOSTS)

    def test_new_rule_counts_from_zero_and_since_boot_uses_totals(self) -> None:
        verdict = ec.judge(self.rules(""), self.rules(bare_accept(3)), UID, HOSTS)
        self.assertEqual(verdict.findings[0][1], 3)
        verdict = ec.judge(None, self.rules(allow(7)), UID, HOSTS)
        self.assertEqual(verdict.allowed[0][1], 7)

    def test_report_names_findings(self) -> None:
        verdict = ec.judge(None, self.rules(bare_accept(2)), UID, HOSTS)
        out = io.StringIO()
        ec.report(verdict, UID, out)
        self.assertIn("FINDING", out.getvalue())
        self.assertIn("FAIL", out.getvalue())


class AllowListTest(unittest.TestCase):
    def test_reads_hosts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "allowlist.json"
            path.write_text(json.dumps({"schema": 1, "hosts": [{"host": "Tiles.Example.org"}]}), encoding="utf-8")
            self.assertEqual(ec.load_allowlist(path), {"tiles.example.org"})

    def test_bad_files_are_errors(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "allowlist.json"
            with self.assertRaises(ec.CheckError):
                ec.load_allowlist(path)
            path.write_text("{bad", encoding="utf-8")
            with self.assertRaises(ec.CheckError):
                ec.load_allowlist(path)
            path.write_text(json.dumps({"hosts": [{"host": "not a host"}]}), encoding="utf-8")
            with self.assertRaises(ec.CheckError):
                ec.load_allowlist(path)

    def test_repository_allow_list_loads(self) -> None:
        self.assertEqual(ec.load_allowlist(ec.DEFAULT_ALLOWLIST), HOSTS)


class DeviceReadTest(unittest.TestCase):
    def test_reads_both_families(self) -> None:
        calls = []

        def fake(command: str, serial: str) -> str:
            calls.append(command)
            return table(allow(1))

        rules = ec.read_rules("serial", "filter", fake)
        self.assertEqual({r.family for r in rules}, {"ipv4", "ipv6"})
        self.assertEqual(calls, ["iptables -w -t filter -L -v -n -x", "ip6tables -w -t filter -L -v -n -x"])

    def test_unreadable_table_is_an_error(self) -> None:
        with self.assertRaises(ec.CheckError):
            ec.read_rules("serial", "filter", lambda command, serial: "su: not found")

    def test_unknown_table_is_an_error(self) -> None:
        with self.assertRaises(ec.CheckError):
            ec.read_rules("serial", "bogus", lambda command, serial: "")


if __name__ == "__main__":
    unittest.main()
