"""Tests for the architecture device check parsers and verdicts. Standard library only, no device.

Run from this directory: python -m unittest test_arccheck
"""

import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[0] / "common"))
sys.path.insert(0, str(HERE))

import arccheck  # noqa: E402
import run_arc  # noqa: E402

SERIAL = "LAB0000001"
UNIX_HEADER = "Num       RefCount Protocol Flags    Type St Inode Path"
TCP_HEADER = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode"
TCP_ROW = "   0: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 {inode} 1 0"
NETLINK_HEADER = "sk               Eth Pid        Groups   Rmem     Wmem     Dump  Locks    Drops    Inode"
NETLINK_ROW = "0000000000000000 0   1234       00000000 0        0        0     2        0        {inode}"

APP_UID = 10234
BRIDGE_PID = 700
APP_PID = 800
LISTENER = 5000


def unix_row(inode, path="", flags="00010000"):
    return f"0000000000000000: 00000002 00000000 {flags} 0001 01 {inode} {path}".rstrip()


def noise(seed: str, count: int) -> bytes:
    """Deterministic bytes that look random, like encrypted pages."""
    out = bytearray()
    block = 0
    while len(out) < count:
        out += hashlib.sha256(f"{seed}:{block}".encode()).digest()
        block += 1
    return bytes(out[:count])


def varint(value: int) -> bytes:
    value &= (1 << 64) - 1
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def modem_client(pid: int, name: str, allow_listed: bool, uid: int = 0, channel: int = 1) -> bytes:
    body = b"\x08" + varint(pid) + b"\x10" + varint(uid)
    encoded = name.encode()
    body += b"\x1a" + varint(len(encoded)) + encoded + b"\x20" + varint(channel)
    if allow_listed:
        body += b"\x28\x01"
    return body


def export(*records) -> str:
    """records.jsonl text with a valid prev/hash chain (the hash is a test value)."""
    lines = []
    prev = "0" * 64
    for index, (kind, data) in enumerate(records):
        digest = hashlib.sha256(f"{index}".encode()).hexdigest()
        lines.append(json.dumps({"i": index, "type": kind, "ts": 0, "data": data, "prev": prev, "hash": digest}))
        prev = digest
    return "\n".join(lines) + "\n"


def event(payload: bytes, field: int = arccheck.MODEM_CLIENT_SEEN_FIELD) -> tuple:
    return ("event", {"type": field, "payload_hex": payload.hex(), "ts_ms": 1})


def journal(txn, state, revert_of=None, reverted_ms=None, committed_ms=1000, feature="feature.a"):
    return ("journal", {"txn_id": txn, "state": state, "feature_id": feature, "revert_of_txn": revert_of,
                        "reverted_ms": reverted_ms, "committed_ms": committed_ms})


class LabGateTest(unittest.TestCase):
    def gate(self, flag=True, marker=SERIAL + "\n", serial=SERIAL, model="Pixel 8", allow=False):
        return arccheck.lab_gate(flag, marker, serial, model, allow)

    def test_both_keys_open_the_gate(self):
        self.assertIsNone(self.gate())

    def test_a_missing_key_or_unclear_marker_refuses(self):
        self.assertIn("--lab-device", self.gate(flag=False))
        self.assertIn("could not be checked", self.gate(marker=None))
        self.assertIn("no marker", self.gate(marker=""))
        self.assertIn("only the device serial", self.gate(marker=f"{SERIAL}\nOTHER\n"))
        self.assertIn("only the device serial", self.gate(marker="X" * 65))
        self.assertIn("not known", self.gate(serial=None))
        self.assertIn("not known", self.gate(serial="unknown"))
        self.assertIn("another device", self.gate(marker="OTHER"))

    def test_no_reason_prints_the_serial(self):
        for reason in (self.gate(marker="OTHER"), self.gate(serial="unknown"), self.gate(flag=False)):
            self.assertNotIn(SERIAL, reason)

    def test_the_reference_model_needs_its_own_flag(self):
        self.assertIn("is the reference model", self.gate(model=arccheck.REFERENCE_MODEL))
        self.assertIsNone(self.gate(model=arccheck.REFERENCE_MODEL, allow=True))


class QrtrTest(unittest.TestCase):
    def tables(self, **overrides):
        tables = {name: "" for name in arccheck.NON_QRTR_TABLES}
        tables["unix"] = UNIX_HEADER + "\n" + unix_row(LISTENER, "@nightjar_mast_bridge") + "\n"
        tables["tcp"] = TCP_HEADER + "\n"
        tables.update(overrides)
        return tables

    def processes(self):
        text = (
            f"P {BRIDGE_PID} 0 /data/adb/nightjar-mast/bin/nightjar-bridge\n"
            f"P {APP_PID} {APP_UID} /system/bin/app_process64\n"
            "P 900 1001 /system/bin/qrtr-ns\n"
            f"L {BRIDGE_PID}\n"
        )
        return arccheck.parse_process_list(text)

    def run_check(self, sockets_text, qrtr_text=None, tables=None, holders=None, app_uid=APP_UID):
        processes, found_holders, bad = self.processes()
        sockets, bad_s = arccheck.parse_socket_list(sockets_text)
        return arccheck.check_qrtr_holders(
            processes, found_holders if holders is None else holders, sockets, app_uid,
            tables or self.tables(), qrtr_text, bad + bad_s)

    def test_only_the_bridge_holds_qrtr(self):
        verdict, bridge = self.run_check(
            f"S {BRIDGE_PID} 3 socket:[6000] QIPCRTR\nS {BRIDGE_PID} 4 socket:[{LISTENER}] UNIX\n"
            f"S {APP_PID} 9 socket:[7000] UNIX\nS 900 3 socket:[8000] QIPCRTR\n")
        self.assertEqual(bridge, BRIDGE_PID)
        self.assertEqual(verdict.status, "pass", verdict.reasons)
        self.assertIn("socket protocol name", verdict.reasons[0])

    def test_an_app_process_with_qrtr_fails(self):
        verdict, _ = self.run_check(f"S {BRIDGE_PID} 3 socket:[6000] QIPCRTR\nS {APP_PID} 9 socket:[7000] QIPCRTR\n")
        self.assertEqual(verdict.status, "fail")
        self.assertIn(f"process {APP_PID}", verdict.reasons[0])

    def test_a_secondary_user_app_uid_counts_as_nightjar(self):
        processes, holders, _ = arccheck.parse_process_list(
            f"P {BRIDGE_PID} 0 /x/nightjar-bridge\nP 801 {APP_UID + 1_000_000} /system/bin/app_process64\n"
            f"L {BRIDGE_PID}\n")
        self.assertIn(801, arccheck.nightjar_pids(processes, APP_UID, holders))

    def test_the_qrtr_table_is_used_without_protocol_names(self):
        qrtr = "Node Port Inode\n0 35 6000\n0 36 7000\n"
        verdict, _ = self.run_check(f"S {BRIDGE_PID} 3 socket:[6000] -\nS {APP_PID} 9 socket:[7000] -\n", qrtr)
        self.assertEqual(verdict.status, "fail")
        verdict, _ = self.run_check(f"S {BRIDGE_PID} 3 socket:[6000] -\n", qrtr)
        self.assertEqual(verdict.status, "pass", verdict.reasons)
        self.assertIn("/proc/net/qrtr", verdict.reasons[0])

    def test_an_unlisted_socket_of_an_app_process_is_not_checked(self):
        verdict, _ = self.run_check(f"S {BRIDGE_PID} 3 socket:[6000] QIPCRTR\nS {APP_PID} 9 socket:[7000] -\n")
        self.assertEqual(verdict.status, "not_checked")

    def test_listed_sockets_of_other_families_are_not_qrtr(self):
        tables = self.tables(tcp=TCP_HEADER + "\n" + TCP_ROW.format(inode=7000) + "\n",
                             netlink=NETLINK_HEADER + "\n" + NETLINK_ROW.format(inode=7001) + "\n")
        verdict, _ = self.run_check(
            f"S {BRIDGE_PID} 3 socket:[6000] QIPCRTR\nS {APP_PID} 9 socket:[7000] -\nS {APP_PID} 10 socket:[7001] -\n",
            tables=tables)
        self.assertEqual(verdict.status, "pass", verdict.reasons)

    def test_tcp_inodes_come_from_the_row_column_not_the_header_index(self):
        inodes, missing = arccheck.listed_inodes(
            self.tables(tcp=TCP_HEADER + "\n" + TCP_ROW.format(inode=4242) + "\n"))
        self.assertIn(4242, inodes)
        self.assertEqual(missing, [])

    def test_an_unclear_bridge_or_unknown_app_uid_is_not_checked(self):
        verdict, bridge = self.run_check(f"S {BRIDGE_PID} 3 socket:[6000] QIPCRTR\n", holders=set())
        self.assertIsNone(bridge)
        self.assertEqual(verdict.status, "not_checked")
        verdict, _ = self.run_check(f"S {BRIDGE_PID} 3 socket:[6000] QIPCRTR\n", app_uid=None)
        self.assertEqual(verdict.status, "not_checked")

    def test_a_bridge_without_qrtr_is_not_checked(self):
        verdict, _ = self.run_check(f"S {BRIDGE_PID} 4 socket:[{LISTENER}] UNIX\n")
        self.assertEqual(verdict.status, "not_checked")
        self.assertIn("no AF_QIPCRTR", verdict.reasons[0])

    def test_bad_lines_are_counted(self):
        processes, holders, bad = arccheck.parse_process_list("P x 0 /a\nQ 1\nL\n")
        self.assertEqual((processes, holders, bad), ({}, set(), 3))
        rows, bad = arccheck.parse_socket_list("S 1 3 pipe:[5] -\nS 1 3 socket:[5] QIPCRTR extra\n")
        self.assertEqual((rows, bad), ([], 2))
        verdict, _ = self.run_check(f"S {BRIDGE_PID} 3 socket:[6000] QIPCRTR\nnoise\n")
        self.assertEqual(verdict.status, "not_checked")

    def test_package_uid_and_qrtr_table_parsing(self):
        self.assertEqual(arccheck.parse_package_uid(f"package:dev.nightjar.mast uid:{APP_UID}\n"), APP_UID)
        self.assertIsNone(arccheck.parse_package_uid("package:dev.nightjar.mast.other uid:1\n"))
        self.assertIsNone(arccheck.parse_qrtr_table(None))
        self.assertIsNone(arccheck.parse_qrtr_table("Node Port\n0 1\n"))


class ModemClientEventTest(unittest.TestCase):
    def test_decode_reads_every_field_and_negative_numbers(self):
        decoded = arccheck.decode_modem_client_seen(modem_client(-5, "/x/nightjar-bridge", True, uid=0, channel=1))
        self.assertEqual(decoded, {"pid": -5, "uid": 0, "process_name": "/x/nightjar-bridge", "channel": 1,
                                   "allow_listed": True})

    def test_bad_protobuf_raises(self):
        for data in (b"\x08", b"\x1a\x05ab", b"\x00\x01", b"\x0b"):
            with self.assertRaises(ValueError):
                arccheck.proto_fields(data)

    def test_the_bridge_marked_allow_listed_passes(self):
        text = export(event(modem_client(BRIDGE_PID, "/x/nightjar-bridge", True)),
                      event(modem_client(4321, "/vendor/bin/other", False)))
        verdict = arccheck.check_bridge_allow_listed(text, BRIDGE_PID, "/x/nightjar-bridge")
        self.assertEqual(verdict.status, "pass", verdict.reasons)

    def test_the_bridge_reported_as_unknown_fails(self):
        text = export(event(modem_client(BRIDGE_PID, "/x/nightjar-bridge", False)))
        self.assertEqual(arccheck.check_bridge_allow_listed(text, BRIDGE_PID, "").status, "fail")

    def test_no_export_or_no_bridge_event_is_not_checked(self):
        self.assertEqual(arccheck.check_bridge_allow_listed(None, BRIDGE_PID, "").status, "not_checked")
        text = export(event(modem_client(4321, "/vendor/bin/other", False)), ("cell", {"x": 1}))
        verdict = arccheck.check_bridge_allow_listed(text, BRIDGE_PID, "/x/nightjar-bridge")
        self.assertEqual(verdict.status, "not_checked")
        self.assertIn("none names the bridge", verdict.reasons[-1])

    def test_events_of_other_types_and_bad_payloads(self):
        records, problems = arccheck.read_export(export(event(b"\x08\x01", field=10), event(b"\x1a\x09ab")))
        self.assertEqual(problems, [])
        events, bad = arccheck.modem_client_events(records)
        self.assertEqual((events, bad), ([], 1))

    def test_a_broken_chain_or_bad_line_is_a_problem(self):
        text = export(("cell", {}), ("cell", {}))
        lines = text.splitlines()
        lines[1] = lines[1].replace('"prev": "', '"prev": "f')
        _, problems = arccheck.read_export("\n".join(lines + ["not json", "[1]"]))
        self.assertEqual(len(problems), 3)


class ResidueTest(unittest.TestCase):
    SAVE = (
        "*filter\n:INPUT ACCEPT [0:0]\n:nj_out - [0:0]\n:bw_OUTPUT - [0:0]\n"
        "-A OUTPUT -j nj_out\n-A nj_out -m owner --uid-owner 10234 -j ACCEPT\n"
        "-A OUTPUT -j bw_OUTPUT\nCOMMIT\n"
    )
    CLEAN = "*filter\n:INPUT ACCEPT [0:0]\n:bw_OUTPUT - [0:0]\n-A OUTPUT -j bw_OUTPUT\nCOMMIT\n"

    def test_firewall_residue_finds_chains_rules_and_jumps(self):
        found = arccheck.firewall_residue(self.SAVE)
        self.assertEqual(len(found), 3)
        self.assertTrue(all(item.startswith("filter: ") for item in found))
        self.assertEqual(arccheck.firewall_residue(self.CLEAN), [])

    def test_mount_residue(self):
        mounts = "overlay /system/bin overlay ro,lowerdir=/data/adb/modules/nightjar_mast/system/bin 0 0\n" \
                 "tmpfs /dev tmpfs rw 0 0\n"
        self.assertEqual(len(arccheck.mount_residue(mounts)), 1)

    def test_check_residue(self):
        clean = arccheck.check_residue(False, {"iptables": self.CLEAN, "ip6tables": self.CLEAN}, "", [], 0)
        self.assertEqual(clean.status, "pass", clean.reasons)
        dirty = arccheck.check_residue(True, {"iptables": self.SAVE, "ip6tables": self.CLEAN}, "",
                                       ["/metadata/magisk/nightjar_mast/sepolicy.rule"], 2)
        self.assertEqual(dirty.status, "fail")
        self.assertEqual(len(dirty.reasons), 6)
        unknown = arccheck.check_residue(None, {"iptables": None}, None, None, None)
        self.assertEqual(unknown.status, "not_checked")
        self.assertEqual(len(unknown.reasons), 6)


class JournalTest(unittest.TestCase):
    BEFORE = export(journal("t1", "committed"), journal("t2", "committed"), journal("t3", "failed"))

    def test_every_applied_change_reverted_passes(self):
        after = export(journal("t1", "reverted", reverted_ms=5000), journal("t2", "committed"),
                       journal("r2", "committed", revert_of="t2", committed_ms=5100), journal("t3", "failed"))
        verdict = arccheck.check_journal(self.BEFORE, after, 4000)
        self.assertEqual(verdict.status, "pass", verdict.reasons)
        self.assertIn("2 applied", verdict.reasons[0])

    def test_a_change_still_applied_or_open_fails(self):
        after = export(journal("t1", "reverted", reverted_ms=5000), journal("t2", "committed"),
                       journal("t4", "begun"))
        verdict = arccheck.check_journal(self.BEFORE, after, 4000)
        self.assertEqual(verdict.status, "fail")
        self.assertEqual(len(verdict.reasons), 2)

    def test_a_revert_from_before_the_uninstall_fails(self):
        after = export(journal("t1", "reverted", reverted_ms=3000), journal("t2", "reverted", reverted_ms=None))
        verdict = arccheck.check_journal(self.BEFORE, after, 4000)
        self.assertEqual(verdict.status, "fail")
        self.assertEqual(len(verdict.reasons), 2)

    def test_a_missing_transaction_fails(self):
        after = export(journal("t1", "reverted", reverted_ms=5000))
        self.assertEqual(arccheck.check_journal(self.BEFORE, after, 4000).status, "fail")

    def test_nothing_applied_or_no_export_is_not_checked(self):
        self.assertEqual(arccheck.check_journal(None, None, None).status, "not_checked")
        nothing = export(journal("t3", "failed"))
        self.assertEqual(arccheck.check_journal(nothing, nothing, 4000).status, "not_checked")
        clean_after = export(journal("t1", "reverted", reverted_ms=5000))
        self.assertEqual(arccheck.check_journal(None, clean_after, None).status, "not_checked")


class WipeTest(unittest.TestCase):
    PAGE = 4096

    def db(self, seed: str, pages: int) -> bytes:
        return noise(seed, pages * self.PAGE)

    def test_windows_skip_low_variety_bytes(self):
        data = bytes(self.PAGE) + self.db("a", 1)
        windows = arccheck.page_windows(data, self.PAGE)
        self.assertEqual(len(windows), 3)
        with self.assertRaises(ValueError):
            arccheck.page_windows(data, 32)

    def test_find_windows_at_any_offset(self):
        window = noise("w", 16)
        data = b"x" * 7 + window + b"y" * 3 + window
        self.assertEqual(arccheck.find_windows(data, {window}), (2, [7, 26]))
        self.assertEqual(arccheck.find_windows(b"short", {window}), (0, []))

    def test_wipe_scan_passes_on_new_data_and_fails_on_an_old_page(self):
        old = self.db("old", 4)
        snap = arccheck.snapshot_files({run_arc.LIVE_DB: old}, self.PAGE)
        new = {run_arc.LIVE_DB: self.db("new", 2), "/data/data/dev.nightjar.mast/files/x": b"abc"}
        self.assertEqual(arccheck.check_wipe(snap, new, "wipe").status, "pass")
        moved = b"\x00" * 24 + old[self.PAGE:2 * self.PAGE]
        verdict = arccheck.check_wipe(snap, {"/data/data/dev.nightjar.mast/cache/c": moved}, "wipe")
        self.assertEqual(verdict.status, "fail")
        self.assertIn("3 old page window(s)", verdict.reasons[0])

    def test_an_unreadable_file_or_empty_snapshot_is_not_checked(self):
        snap = arccheck.snapshot_files({run_arc.LIVE_DB: self.db("old", 1)}, self.PAGE)
        self.assertEqual(arccheck.check_wipe(snap, {"/a": None}, "wipe").status, "not_checked")
        self.assertEqual(arccheck.check_wipe(snap, {}, "wipe", skipped=["x"]).status, "not_checked")
        empty = arccheck.snapshot_files({run_arc.LIVE_DB: bytes(self.PAGE)}, self.PAGE)
        self.assertEqual(arccheck.check_wipe(empty, {}, "wipe").status, "not_checked")
        with self.assertRaises(ValueError):
            arccheck.check_wipe(snap, {}, "other")

    def test_retention_searches_only_changed_pages(self):
        old = self.db("old", 4)
        snap = arccheck.snapshot_files({run_arc.LIVE_DB: old}, self.PAGE)
        live = old[:3 * self.PAGE] + self.db("changed", 1)
        clean = {run_arc.LIVE_DB: live, run_arc.DB_FILES[1]: self.db("wal", 2)}
        self.assertEqual(arccheck.check_wipe(snap, clean, "retention", run_arc.LIVE_DB).status, "pass")
        wal = b"\x00" * 56 + old[3 * self.PAGE:]
        dirty = {run_arc.LIVE_DB: live, run_arc.DB_FILES[1]: wal}
        self.assertEqual(arccheck.check_wipe(snap, dirty, "retention", run_arc.LIVE_DB).status, "fail")
        same = {run_arc.LIVE_DB: old}
        self.assertEqual(arccheck.check_wipe(snap, same, "retention", run_arc.LIVE_DB).status, "not_checked")
        self.assertEqual(arccheck.check_wipe(snap, {}, "retention", run_arc.LIVE_DB).status, "not_checked")

    def test_snapshot_round_trip(self):
        snap = arccheck.snapshot_files({run_arc.LIVE_DB: self.db("old", 2)}, self.PAGE)
        again = arccheck.WipeSnapshot.from_json(json.loads(json.dumps(snap.to_json())))
        self.assertEqual((again.page_size, again.files, again.windows), (snap.page_size, snap.files, snap.windows))
        bad = snap.to_json()
        bad["windows"] = ["abcd"]
        with self.assertRaises(ValueError):
            arccheck.WipeSnapshot.from_json(bad)


class DriverTest(unittest.TestCase):
    def test_report_merges_commands_and_sets_the_exit_code(self):
        with tempfile.TemporaryDirectory() as folder:
            out = Path(folder)
            code = run_arc.write_report(out, "qrtr", {"model": "x"}, [arccheck.Verdict("a", "pass", [])])
            self.assertEqual(code, 0)
            code = run_arc.write_report(out, "journal", None, [arccheck.Verdict("b", "not_checked", ["why"])])
            self.assertEqual(code, 2)
            report = json.loads((out / "report.json").read_text(encoding="utf-8"))
            self.assertEqual([c["check"] for c in report["checks"]], ["b", "a"])
            self.assertEqual(report["result"], "not_checked")
            code = run_arc.write_report(out, "uninstall", None, [arccheck.Verdict("c", "fail", ["x"])])
            self.assertEqual(code, 1)
            self.assertIn("Result: FAIL", (out / "report.txt").read_text(encoding="utf-8"))

    def test_overall_of_nothing_is_not_checked(self):
        self.assertEqual(run_arc.overall([]), "not_checked")

    def test_state_changing_commands_need_their_flags(self):
        with self.assertRaises(SystemExit):
            run_arc.parse_args(["--lab-device", "uninstall"])
        with self.assertRaises(SystemExit):
            run_arc.parse_args(["--lab-device", "wipe-snapshot", "--page-size", "3000"])
        args = run_arc.parse_args(["--lab-device", "uninstall", "--confirm-reboot"])
        self.assertEqual((args.settle_s, args.boot_timeout_s), (90, 300))

    def test_every_supported_provider_has_an_uninstall_command(self):
        self.assertEqual(set(run_arc.UNINSTALL_COMMANDS), {"Magisk", "KernelSU", "APatch"})
        for command in run_arc.UNINSTALL_COMMANDS.values():
            self.assertIn(arccheck.MODULE_ID, command)


if __name__ == "__main__":
    unittest.main()
