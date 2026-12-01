"""Tests for the bridge security parsers and verdicts. Standard library only, no device needed.

Run from this directory: python -m unittest test_procnet
"""

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "common"))

import procnet  # noqa: E402
import run  # noqa: E402

TCP_HEADER = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode"
TCP_ROW = "   0: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 {inode} 1 0"
UNIX_HEADER = "Num       RefCount Protocol Flags    Type St Inode Path"


def unix_row(inode, path="", flags="00010000", state="01"):
    return f"0000000000000000: 00000002 00000000 {flags} 0001 {state} {inode} {path}".rstrip()


def tables(**overrides):
    base = {t: TCP_HEADER + "\n" for t in procnet.REQUIRED_INET_TABLES + procnet.OPTIONAL_INET_TABLES}
    base.update(overrides)
    return base


class SocketRules(unittest.TestCase):
    def unix(self, *rows):
        return "\n".join([UNIX_HEADER, *rows]) + "\n"

    def test_unix_only_bridge_passes(self):
        unix = self.unix(unix_row(100, "@nightjar_mast_bridge"), unix_row(101, flags="00000000", state="03"))
        verdict = procnet.check_sockets({100, 101}, tables(), unix)
        self.assertEqual(verdict.status, "pass", verdict.reasons)

    def test_tcp_socket_owned_by_the_bridge_fails(self):
        unix = self.unix(unix_row(100, "@nightjar_mast_bridge"))
        verdict = procnet.check_sockets({100, 555}, tables(tcp=TCP_HEADER + "\n" + TCP_ROW.format(inode=555)), unix)
        self.assertEqual(verdict.status, "fail")
        self.assertIn("tcp", verdict.reasons[0])

    def test_tcp_socket_of_another_process_is_ignored(self):
        unix = self.unix(unix_row(100, "@nightjar_mast_bridge"))
        verdict = procnet.check_sockets({100}, tables(tcp6=TCP_HEADER + "\n" + TCP_ROW.format(inode=777)), unix)
        self.assertEqual(verdict.status, "pass")

    def test_extra_listener_fails(self):
        unix = self.unix(unix_row(100, "@nightjar_mast_bridge"), unix_row(102, "@debug_port"))
        verdict = procnet.check_sockets({100, 102}, tables(), unix)
        self.assertEqual(verdict.status, "fail")
        self.assertIn("@debug_port", verdict.reasons[0])

    def test_unreadable_required_table_is_not_checked(self):
        unix = self.unix(unix_row(100, "@nightjar_mast_bridge"))
        verdict = procnet.check_sockets({100}, tables(udp6=None), unix)
        self.assertEqual(verdict.status, "not_checked")

    def test_missing_raw_table_is_fine(self):
        unix = self.unix(unix_row(100, "@nightjar_mast_bridge"))
        verdict = procnet.check_sockets({100}, tables(raw=None, raw6=None), unix)
        self.assertEqual(verdict.status, "pass")

    def test_garbled_table_is_not_checked(self):
        unix = self.unix(unix_row(100, "@nightjar_mast_bridge"))
        verdict = procnet.check_sockets({100}, tables(tcp="garbage\n"), unix)
        self.assertEqual(verdict.status, "not_checked")

    def test_no_bridge_sockets_is_not_checked(self):
        verdict = procnet.check_sockets(set(), tables(), self.unix())
        self.assertEqual(verdict.status, "not_checked")

    def test_fd_links_give_socket_inodes(self):
        inodes, count = procnet.socket_inodes("socket:[12]\n/dev/null\nanon_inode:[eventfd]\nsocket:[13]\n\n")
        self.assertEqual(inodes, {12, 13})
        self.assertEqual(count, 4)

    def test_listener_inode_needs_exactly_one_listener(self):
        one = self.unix(unix_row(7, "@nightjar_mast_bridge"), unix_row(8, "@nightjar_mast_bridge", flags="0"))
        self.assertEqual(procnet.listener_inode(one), 7)
        two = self.unix(unix_row(7, "@nightjar_mast_bridge"), unix_row(9, "@nightjar_mast_bridge"))
        self.assertIsNone(procnet.listener_inode(two))
        self.assertIsNone(procnet.listener_inode(self.unix()))

    def test_pids_holding_inode(self):
        dump = "123 socket:[7]\n456 socket:[8]\nbad line\n789 socket:[7]\n"
        self.assertEqual(procnet.pids_holding_inode(dump, 7), {123, 789})


class SelinuxRules(unittest.TestCase):
    PS = "LABEL                          USER   PID  PPID  VSZ RSS WCHAN ADDR S NAME\n" \
         "u:r:magisk:s0                  root   4321 1    10  10  0     0    S nightjar-bridge\n" \
         "u:r:kernel:s0                  root   99   2    0   0   0     0    S kworker\n"

    def test_root_provider_domain_and_enforcing_pass(self):
        label = procnet.label_of_pid(self.PS, 4321)
        self.assertEqual(procnet.check_selinux(label, "Enforcing\n").status, "pass")

    def test_kernel_domain_fails(self):
        label = procnet.label_of_pid(self.PS, 99)
        self.assertEqual(procnet.check_selinux(label, "Enforcing").status, "fail")

    def test_permissive_fails(self):
        self.assertEqual(procnet.check_selinux("u:r:su:s0", "Permissive").status, "fail")

    def test_unknown_domain_fails_and_missing_label_is_not_checked(self):
        self.assertEqual(procnet.check_selinux("u:r:untrusted_app:s0", "Enforcing").status, "fail")
        self.assertEqual(procnet.check_selinux(None, "Enforcing").status, "not_checked")
        self.assertEqual(procnet.check_selinux("garbage", "Enforcing").status, "not_checked")
        self.assertIsNone(procnet.label_of_pid(self.PS, 5))


class DatabaseRules(unittest.TestCase):
    def test_plain_sqlite_header_fails(self):
        hex_text = " ".join(f"{b:02x}" for b in procnet.SQLITE_HEADER)
        self.assertEqual(procnet.check_db_header(hex_text).status, "fail")

    def test_random_header_passes(self):
        self.assertEqual(procnet.check_db_header("8f 21 " * 8).status, "pass")

    def test_short_or_missing_header_is_not_checked(self):
        self.assertEqual(procnet.check_db_header("53 51").status, "not_checked")
        self.assertEqual(procnet.check_db_header(None).status, "not_checked")


class ProbeAndLogRules(unittest.TestCase):
    def probe(self, **fields):
        base = {"uid": 2000, "connected": True, "connect_errno": 0, "bytes_before_close": 0,
                "closed_by_peer": True, "timed_out": False, "read_errno": 0, "elapsed_ms": 4}
        base.update(fields)
        return json.dumps(base)

    def test_closed_before_any_frame_with_a_reject_passes(self):
        self.assertEqual(run.judge_probe(self.probe(), 1).status, "pass")

    def test_bytes_before_close_fail(self):
        self.assertEqual(run.judge_probe(self.probe(bytes_before_close=12), 1).status, "fail")

    def test_open_connection_fails(self):
        self.assertEqual(run.judge_probe(self.probe(timed_out=True, closed_by_peer=False), 1).status, "fail")

    def test_no_reject_log_line_fails(self):
        self.assertEqual(run.judge_probe(self.probe(), 0).status, "fail")

    def test_wrong_uid_or_no_bridge_is_not_checked(self):
        self.assertEqual(run.judge_probe(self.probe(uid=0), 1).status, "not_checked")
        self.assertEqual(run.judge_probe(self.probe(connected=False, connect_errno=111), 0).status, "not_checked")
        self.assertEqual(run.judge_probe("", 0).status, "not_checked")

    def test_reject_lines_are_counted_by_reason(self):
        log = (
            "11-22 10:00:00.000  4321  4330 W NjBridge: ipc: AUTH_REJECT: uid_mismatch\n"
            "11-22 10:00:01.000  4321  4330 W NjBridge: ipc: AUTH_REJECT: certificate_mismatch\n"
            "11-22 10:00:02.000  4321  4330 I NjBridge: ipc: refused a second connection\n"
            "11-22 10:00:03.000  1000  1000 W Other: AUTH_REJECT: uid_mismatch\n"
        )
        self.assertEqual(procnet.count_auth_rejects(log), 2)
        self.assertEqual(procnet.count_auth_rejects(log, "certificate_mismatch"), 1)

    def test_instrumentation_results(self):
        self.assertEqual(run.judge_instrumentation("...\nOK (3 tests)\n").status, "pass")
        self.assertEqual(run.judge_instrumentation("There were 2 failures:\n").status, "fail")
        self.assertEqual(run.judge_instrumentation("OK (0 tests)\n").status, "not_checked")
        self.assertEqual(run.judge_instrumentation("INSTRUMENTATION_FAILED\n").status, "not_checked")


class HookChannelScan(unittest.TestCase):
    def test_side_channels_are_found_and_comments_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "kotlin" / "x"
            src.mkdir(parents=True)
            (src / "Bad.kt").write_text(
                "fun f(c: Context) {\n    c.sendBroadcast(Intent(\"a\").putExtra(\"k\", 1))\n}\n", encoding="utf-8"
            )
            (src / "Fine.kt").write_text(
                "// never call sendBroadcast here\n/* putExtra( is banned */\nfun g() = bindService()\n",
                encoding="utf-8",
            )
            findings = run.scan_hook_channels(Path(tmp))
        self.assertEqual(len(findings), 2)
        self.assertTrue(all(item.startswith("kotlin/x/Bad.kt:2:") for item in findings))


class SafetyArguments(unittest.TestCase):
    def test_lab_device_flag_is_required(self):
        with self.assertRaises(SystemExit):
            run.parse_args([])

    def test_resign_app_needs_data_loss_consent(self):
        with self.assertRaises(SystemExit):
            run.parse_args(["--lab-device", "--resign-app"])
        args = run.parse_args(["--lab-device", "--resign-app", "--accept-app-data-loss"])
        self.assertTrue(args.resign_app)


if __name__ == "__main__":
    unittest.main()
